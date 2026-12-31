// Windows IMAPI writes the disc. PowerShell only compiles and starts this helper.
using System;
using System.Globalization;
using System.IO;
using System.Runtime.InteropServices;
using System.Runtime.InteropServices.ComTypes;
using System.Text;

public static class SoranixAudioCd
{
    // The automation method takes a native IStream, not a managed stream or a file name.
    [ComImport, Guid("27354154-8F64-5B0F-8F00-5D77AFBE261E")]
    [InterfaceType(ComInterfaceType.InterfaceIsIDispatch)]
    private interface IAudioTrackWriter
    {
        [DispId(0x200)]
        void PrepareMedia();

        [DispId(0x201)]
        void AddAudioTrack([MarshalAs(UnmanagedType.Interface)] IStream stream);

        [DispId(0x203)]
        void ReleaseMedia();
    }

    [DllImport("shlwapi.dll", CharSet = CharSet.Unicode, ExactSpelling = true, PreserveSig = false)]
    private static extern void SHCreateStreamOnFileEx(string path, uint mode, uint attributes,
        [MarshalAs(UnmanagedType.Bool)] bool create, IStream template, out IStream stream);

    private static dynamic Create(string name)
    {
        return Activator.CreateInstance(Type.GetTypeFromProgID("IMAPI2." + name, true));
    }

    private static void Release(object value)
    {
        if (value != null) Marshal.FinalReleaseComObject(value);
    }

    private static dynamic Recorder(string id)
    {
        dynamic recorder = Create("MsftDiscRecorder2");
        try { recorder.InitializeDiscRecorder(id); }
        catch { Release(recorder); throw; }
        return recorder;
    }

    // Progress for Soranix. If Soranix is gone, the disc is still finished.
    private static void Say(string line)
    {
        try { Console.WriteLine(line); }
        catch (IOException) { }
    }

    private static string Encode(string value)
    {
        return Convert.ToBase64String(Encoding.UTF8.GetBytes(value));
    }

    private static int AvailableSectors(object recorder)
    {
        dynamic data = Create("MsftDiscFormat2Data");
        try
        {
            data.Recorder = recorder;
            return (int)data.FreeSectorsOnMedia;
        }
        catch (COMException) { return 0; }
        finally { Release(data); }
    }

    private static string Describe(Exception error)
    {
        return error is COMException
            ? string.Format("{0} (0x{1:X8})", error.Message, error.HResult)
            : error.Message;
    }

    private static void Scan()
    {
        dynamic master = Create("MsftDiscMaster2");
        dynamic format = Create("MsftDiscFormat2TrackAtOnce");
        try
        {
            for (int index = 0; index < (int)master.Count; index++)
            {
                string id = master[index];
                dynamic recorder = null;
                try
                {
                    recorder = Recorder(id);
                    if (!format.IsRecorderSupported(recorder)) continue;
                    string label = ((string)recorder.ProductId).Trim();
                    var paths = (Array)recorder.VolumePathNames;
                    if (paths != null && paths.Length > 0) label += " (" + paths.GetValue(0) + ")";
                    int sectors = 0;
                    bool blank = false;
                    try
                    {
                        format.Recorder = recorder;
                        blank = format.IsCurrentMediaSupported(recorder) && format.MediaPhysicallyBlank;
                        if (blank) sectors = AvailableSectors(recorder);
                    }
                    catch (COMException) { /* Drive is present, but a blank CD's size is unavailable. */ }
                    Console.WriteLine("DRIVE\t{0}\t{1}\t{2}\t{3}", Encode(id), Encode(label), sectors, blank ? 1 : 0);
                }
                catch (COMException) { /* Try the remaining drives if one was disconnected. */ }
                finally { Release(recorder); }
            }
        }
        finally
        {
            Release(format);
            Release(master);
        }
    }

    private static void Burn(string id, string[] files)
    {
        if (files.Length < 1 || files.Length > 99) throw new IOException("An audio CD needs 1 to 99 tracks.");
        long sectors = 150L * (files.Length - 1); // Track-at-once inserts two seconds between tracks.
        foreach (string file in files)
        {
            long size = new FileInfo(file).Length;
            if (size == 0 || size % 4 != 0) throw new IOException("A prepared audio track is incomplete.");
            sectors += Math.Max(300, (size + 2351) / 2352); // IMAPI pads tracks shorter than four seconds.
        }

        dynamic recorder = null;
        dynamic format = null;
        IAudioTrackWriter writer = null;
        bool prepared = false;
        string step = "Opening the CD writer";
        try
        {
            recorder = Recorder(id);
            format = Create("MsftDiscFormat2TrackAtOnce");
            format.Recorder = recorder;
            format.ClientName = "Soranix";
            writer = (IAudioTrackWriter)(object)format;

            step = "Checking the blank CD";
            if (!format.IsCurrentMediaSupported(recorder) || !(bool)format.MediaPhysicallyBlank)
                throw new IOException("Insert a blank CD-R or CD-RW in the selected writer.");

            // Read capacity using the same format as the drive scan, before opening a write session.
            int capacity = AvailableSectors(recorder);
            if (capacity > 0 && sectors > capacity)
                throw new IOException("The selected tracks do not fit on this CD. Remove tracks and try again.");

            step = "Preparing the CD for writing";
            writer.PrepareMedia();
            prepared = true;
            for (int index = 0; index < files.Length; index++)
            {
                step = "Writing track " + (index + 1).ToString(CultureInfo.InvariantCulture);
                IStream stream;
                SHCreateStreamOnFileEx(files[index], 0x20, 0, false, null, out stream);
                try
                {
                    Say("TRACK\t" + (index + 1).ToString(CultureInfo.InvariantCulture));
                    writer.AddAudioTrack(stream);
                }
                finally { Release(stream); }
            }

            step = "Finalizing the audio CD";
            Say("FINALIZE");
            // ReleaseMedia finalizes by default.
            prepared = false;
            writer.ReleaseMedia();
        }
        catch (Exception error)
        {
            if (prepared)
            {
                try { writer.ReleaseMedia(); }
                catch (COMException) { /* Keep the error that caused the write to fail. */ }
            }
            throw new IOException(step + ": " + Describe(error), error);
        }
        finally
        {
            Release(format);
            Release(recorder);
        }
    }

    public static int Run(string operation, string id, string[] files)
    {
        try
        {
            if (operation == "scan") Scan();
            else if (operation == "burn") Burn(id, files);
            else throw new ArgumentException("Unknown CD operation.");
            return 0;
        }
        catch (Exception e)
        {
            Console.WriteLine("ERROR\t" + Describe(e).Replace('\r', ' ').Replace('\n', ' '));
            return 1;
        }
    }
}
